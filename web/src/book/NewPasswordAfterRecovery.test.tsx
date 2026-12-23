import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { act, cleanup, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { createI18n } from '../i18n'
import { BookGate } from './BookGate'
import { OldPasswordNotice } from './OldPasswordNotice'
import { applyBookStatus } from './useBook'

// Synthetic values only: canary passwords and a made-up recovery key.
const PASSWORD = 'CANARY_PASSWORD_292a'
const NEW_PASSWORD = 'CANARY_NEW_PASSWORD_292b'
const KEY = 'ABCD-EFGH-JKMN-PQRS-TVWX-YZ01-2345-6789-ABCD-EFGH-JKMN-PQRS-TVWX-Z9Y8'

const REGISTER = 'REGISTER'

const post = vi.fn()
const get = vi.fn()
vi.mock('../api/client', () => ({
  api: {
    GET: (...args: unknown[]) => get(...args),
    POST: (...args: unknown[]) => post(...args),
  },
}))
const socket = vi.hoisted(() => ({ outOfReach: false }))
vi.mock('../importer/useImport', () => ({ useImportEvents: () => socket.outOfReach }))

function status(state: 'LOCKED' | 'UNLOCKED', stateNumber: number) {
  return { state, encrypted: true, recoveryKeyPending: false, replacements: 0, stateNumber }
}

const refused = (code: string) => ({ data: undefined, error: { code, params: {} } })

/** A window on a book that is locked, unless said otherwise; unlocking it answers number 2. */
function openGate(state = status('LOCKED', 1)) {
  get.mockResolvedValue({ data: { ...state, secretsAllowed: true } })
  const client = createQueryClient()
  render(
    <MantineProvider>
      <I18nextProvider i18n={createI18n('en')}>
        <QueryClientProvider client={client}>
          <MemoryRouter>
            <BookGate>
              <OldPasswordNotice />
              <p>{REGISTER}</p>
            </BookGate>
          </MemoryRouter>
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
  return client
}

async function unlockWithKey() {
  await userEvent.click(await screen.findByRole('button', { name: 'Forgot password?' }))
  await userEvent.type(screen.getByLabelText('Recovery key'), KEY)
  await userEvent.click(screen.getByRole('button', { name: 'Unlock' }))
}

async function setPassword(password: string) {
  await userEvent.type(screen.getByLabelText('New password'), password)
  await userEvent.type(screen.getByLabelText('Type the new password again'), password)
  await userEvent.click(screen.getByRole('button', { name: 'Set password' }))
}

const step = () => screen.findByRole('heading', { name: 'Set a new password' })

beforeEach(() => {
  post.mockReset()
  get.mockReset()
  sessionStorage.clear()
  socket.outOfReach = false
})

describe('after an unlock with the recovery key', () => {
  beforeEach(() => post.mockResolvedValueOnce({ data: status('UNLOCKED', 2) }))

  it('asks for a new password before the register, and changes it with the key', async () => {
    openGate()
    await unlockWithKey()
    await step()
    expect(screen.queryByText('REGISTER')).toBeNull()
    expect(screen.getByLabelText('New password')).toHaveAttribute('autocomplete', 'new-password')

    post.mockResolvedValueOnce({ data: status('UNLOCKED', 2) })
    await setPassword(NEW_PASSWORD)
    await screen.findByText('REGISTER')
    expect(post).toHaveBeenLastCalledWith('/api/book/password', {
      body: { recoveryKey: KEY, newPassword: NEW_PASSWORD },
    })
    expect(screen.queryByRole('status')).toBeNull()
  })

  it('warns about a short password, and refuses two that differ', async () => {
    openGate()
    await unlockWithKey()
    await step()
    await userEvent.type(screen.getByLabelText('New password'), 'short')
    expect(screen.getByText(/This password is short/)).toBeInTheDocument()
    await userEvent.type(screen.getByLabelText('Type the new password again'), 'other')
    await userEvent.click(screen.getByRole('button', { name: 'Set password' }))
    expect(screen.getByText('The passwords do not match.')).toBeInTheDocument()
    expect(post).toHaveBeenCalledTimes(1)
  })

  it('stays on the step when the change fails', async () => {
    openGate()
    await unlockWithKey()
    await step()
    post.mockResolvedValueOnce(refused('INTERNAL_ERROR'))
    await setPassword(NEW_PASSWORD)
    expect(await screen.findByRole('alert')).toBeInTheDocument()
    expect(screen.queryByText('REGISTER')).toBeNull()
  })

  it('does not ask again when the answer comes while the server was out of reach', async () => {
    const client = openGate()
    await unlockWithKey()
    await step()
    let answer: (value: unknown) => void = () => {}
    post.mockReturnValueOnce(new Promise((resolve) => (answer = resolve)))
    await setPassword(NEW_PASSWORD)
    // The page is taken off the screen, and the answer arrives while it is gone.
    socket.outOfReach = true
    applyBookStatus(client, { ...status('UNLOCKED', 2), recoveryKeyPending: true })
    await waitFor(() => expect(screen.queryByLabelText('New password')).toBeNull())
    answer({ data: status('UNLOCKED', 2) })
    await waitFor(() => expect(sessionStorage.length).toBe(0))
    socket.outOfReach = false
    applyBookStatus(client, status('UNLOCKED', 2))
    await screen.findByText(REGISTER)
  })

  it('shows the book when the saved note cannot be read', async () => {
    openGate()
    await unlockWithKey()
    await step()
    cleanup()
    sessionStorage.setItem('moneyredux.oldPasswordKept', '{CANARY')
    openGate(status('UNLOCKED', 2))
    await screen.findByText(REGISTER)
    expect(screen.queryByRole('status')).toBeNull()
  })

  it('can be skipped, leaving a notice until the book is locked', async () => {
    const client = openGate()
    await unlockWithKey()
    await step()
    await userEvent.click(screen.getByRole('button', { name: 'Later' }))
    await screen.findByText('REGISTER')
    expect(screen.getByRole('status')).toHaveTextContent('is still the old one')
    expect(post).toHaveBeenCalledTimes(1)
    // What outlasts the page holds no key and no password.
    expect(Object.values({ ...sessionStorage }).join()).not.toContain(KEY)

    // Locked, then opened with the password, as from another window.
    applyBookStatus(client, status('LOCKED', 3))
    await screen.findByRole('heading', { name: 'Unlock your book' })
    applyBookStatus(client, status('UNLOCKED', 4))
    await screen.findByText('REGISTER')
    expect(screen.queryByRole('status')).toBeNull()
    expect(screen.queryByRole('heading', { name: 'Set a new password' })).toBeNull()
  })

  it('drops the notice when the password is changed in another window', async () => {
    const client = openGate()
    await unlockWithKey()
    await step()
    await userEvent.click(screen.getByRole('button', { name: 'Later' }))
    expect(await screen.findByRole('status')).toHaveTextContent('is still the old one')

    act(() => applyBookStatus(client, { ...status('UNLOCKED', 2), passwordChanges: 1 }))
    await waitFor(() => expect(screen.queryByRole('status')).toBeNull())
  })

  it('forgets the step when the book is locked before it is answered', async () => {
    const client = openGate()
    await unlockWithKey()
    await step()
    applyBookStatus(client, status('LOCKED', 3))
    await screen.findByRole('heading', { name: 'Unlock your book' })
    applyBookStatus(client, status('UNLOCKED', 4))
    await screen.findByText('REGISTER')
  })

  it('keeps the notice over a reload of the page', async () => {
    openGate()
    await unlockWithKey()
    await step()
    cleanup()
    openGate(status('UNLOCKED', 2))
    expect(await screen.findByRole('status')).toHaveTextContent('is still the old one')
  })
})

describe('a key file that cannot be used', () => {
  it('says the book has no working password when the step is skipped', async () => {
    post.mockResolvedValueOnce(refused('BOOK_KEY_FILE_MISSING'))
    openGate()
    await userEvent.type(await screen.findByLabelText('Password'), PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Unlock' }))
    await screen.findByRole('heading', { name: 'Unlock with the recovery key' })
    post.mockResolvedValueOnce({ data: status('UNLOCKED', 2) })
    await userEvent.type(screen.getByLabelText('Recovery key'), KEY)
    await userEvent.click(screen.getByRole('button', { name: 'Unlock' }))
    await step()
    await userEvent.click(screen.getByRole('button', { name: 'Later' }))
    await waitFor(() =>
      expect(screen.getByRole('status')).toHaveTextContent('has no working password'),
    )
  })
})

describe('an unlock with the password', () => {
  it('never shows the step or the notice', async () => {
    post.mockResolvedValueOnce({ data: status('UNLOCKED', 2) })
    openGate()
    await userEvent.type(await screen.findByLabelText('Password'), PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Unlock' }))
    await screen.findByText('REGISTER')
    expect(screen.queryByRole('heading', { name: 'Set a new password' })).toBeNull()
    expect(screen.queryByRole('status')).toBeNull()
  })

  it('is not preceded by a step left over from a recovery key that was refused', async () => {
    post.mockResolvedValueOnce(refused('UNLOCK_FAILED'))
    const client = openGate()
    await unlockWithKey()
    await screen.findByRole('alert')
    applyBookStatus(client, status('UNLOCKED', 2))
    await screen.findByText('REGISTER')
  })
})
