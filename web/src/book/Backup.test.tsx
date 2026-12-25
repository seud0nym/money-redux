import { MantineProvider } from '@mantine/core'
import type { QueryClient } from '@tanstack/react-query'
import { QueryClientProvider } from '@tanstack/react-query'
import { act, cleanup, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { createI18n } from '../i18n'
import { BackupSettings, RestorePendingNotice } from './BackupSettings'
import { DamagedBookPage } from './DamagedBookPage'
import { SetupPage } from './SetupPage'
import { UnlockPage } from './UnlockPage'
import { applyBookStatus, BOOK_STATE_KEY, setRekeyDone, useKnownBookState } from './useBook'
import { copyFileName, type CopyRequest } from './useBackup'

// Synthetic values only.
const BACKUP_PASSWORD = 'CANARY_BACKUP_PASSWORD_51f0'
const PASSWORD = 'CANARY_PASSWORD_51f0'
const OWN_PASSWORD = 'CANARY_OWN_PASSWORD_51f0'
const KEY = 'ABCD-EFGH-JKMN-PQRS-TVWX-YZ01-2345-6789-ABCD-EFGH-JKMN-PQRS-TVWX-Z9Y8'

const post = vi.fn()
const get = vi.fn()
vi.mock('../api/client', () => ({
  api: {
    GET: (...args: unknown[]) => get(...args),
    POST: (...args: unknown[]) => post(...args),
  },
}))

type State = 'NO_BOOK' | 'LOCKED' | 'UNLOCKED' | 'DAMAGED'

/** `signedIn` is what only server mode says. */
function clientFor(state: State, encrypted: boolean, secretsAllowed = true, signedIn = false) {
  const client = createQueryClient()
  client.setDefaultOptions({ queries: { retry: false } })
  client.setQueryData(BOOK_STATE_KEY, { state, encrypted, secretsAllowed, signedIn })
  return client
}

/** As the gate does: the settings are gone while the book is not open. */
function GatedBackup() {
  return useKnownBookState()?.state === 'UNLOCKED' ? <BackupSettings /> : null
}

function renderWith(node: React.ReactNode, client: QueryClient) {
  render(
    <MantineProvider>
      <I18nextProvider i18n={createI18n('en')}>
        <QueryClientProvider client={client}>{node}</QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
  return client
}

const refused = (code: string) => ({ data: undefined, error: { code, params: {} } })
const backupFile = () => new File(['CANARY'], 'CANARY_BACKUP_NAME.age')
const button = (name: string) => screen.getByRole('button', { name })

/** The form a restore sent, from the request's own serializer. */
function sentForm(call = 0): Record<string, FormDataEntryValue> {
  const options = post.mock.calls[call][1] as { bodySerializer: () => FormData }
  return Object.fromEntries(options.bodySerializer().entries())
}

async function fillRestore() {
  await userEvent.upload(
    // Mantine's FileInput is a button; the input it opens is hidden beside it.
    document.querySelector<HTMLInputElement>('input[type="file"]')!,
    backupFile(),
  )
  const fields = screen.getAllByLabelText('Backup password')
  await userEvent.type(fields[fields.length - 1], BACKUP_PASSWORD)
}

beforeEach(() => {
  post.mockReset()
  get.mockReset()
  get.mockResolvedValue({ data: undefined, error: { code: 'INTERNAL_ERROR', params: {} } })
  setRekeyDone(null)
})

describe('making a backup', () => {
  it('says that the password and Argon2id are what protect a backup against guessing', () => {
    renderWith(<BackupSettings />, clientFor('UNLOCKED', true))
    expect(screen.getByText(/only the strength of your passwords.*Argon2id/)).toBeInTheDocument()
    cleanup()
    renderWith(<BackupSettings />, clientFor('UNLOCKED', false))
    expect(screen.getByText(/only the password's strength.*Argon2id/)).toBeInTheDocument()
    expect(screen.getByText(/This book is not encrypted, so the backup password/)).toBeVisible()
  })

  it('sends the password once it is typed twice, and saves the file under a fixed name', async () => {
    const created = vi.fn(() => 'blob:backup')
    vi.stubGlobal('URL', Object.assign(URL, { createObjectURL: created, revokeObjectURL: vi.fn() }))
    let savedAs = ''
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (
      this: HTMLAnchorElement,
    ) {
      savedAs = this.download
    })
    const blob = new Blob(['age'])
    post.mockResolvedValueOnce({ data: blob })
    const client = renderWith(<BackupSettings />, clientFor('UNLOCKED', true))

    await userEvent.type(screen.getByLabelText('Backup password'), BACKUP_PASSWORD)
    expect(screen.getByLabelText('Backup password')).toHaveAttribute('autocomplete', 'new-password')
    await userEvent.type(screen.getByLabelText('Type the backup password again'), 'other')
    await userEvent.click(button('Make a backup'))
    expect(post).not.toHaveBeenCalled()
    await userEvent.clear(screen.getByLabelText('Type the backup password again'))
    await userEvent.type(screen.getByLabelText('Type the backup password again'), BACKUP_PASSWORD)
    await userEvent.click(button('Make a backup'))

    expect(await screen.findByText(/The backup is made/)).toBeInTheDocument()
    expect(post).toHaveBeenCalledWith('/api/book/backup', {
      body: { backupPassword: BACKUP_PASSWORD },
      parseAs: 'blob',
    })
    expect(created).toHaveBeenCalledWith(blob)
    expect(savedAs).toMatch(/^money-redux-backup-\d{4}-\d\d-\d\d\.age$/)
    expect(screen.getByLabelText('Backup password')).toHaveValue('')
    const kept = client
      .getMutationCache()
      .getAll()
      .map((m) => (m.state.variables as CopyRequest | undefined)?.filePassword.take())
    expect(kept.join('')).toBe('')
    click.mockRestore()
  })

  it('names the file by its local day', () => {
    const day = new Date(2026, 0, 5, 23, 59)
    expect(copyFileName('backup', day)).toBe('money-redux-backup-2026-01-05.age')
    expect(copyFileName('export', day)).toBe('money-redux-export-2026-01-05.age')
  })

  it.each(['BOOK_KEY_FILE_MISSING', 'BOOK_KEY_FILE_INVALID', 'UNLOCK_FAILED'])(
    'says what to do when the key file is not there to back up (%s)',
    async (code) => {
      post.mockResolvedValueOnce(refused(code))
      renderWith(<BackupSettings />, clientFor('UNLOCKED', true))
      await userEvent.type(screen.getByLabelText('Backup password'), BACKUP_PASSWORD)
      await userEvent.type(screen.getByLabelText('Type the backup password again'), BACKUP_PASSWORD)
      await userEvent.click(button('Make a backup'))
      expect(await screen.findByRole('alert')).toHaveTextContent(
        /change the password with the reco/,
      )
    },
  )

  it('says how to be sure of the password after a recovery-key unlock', async () => {
    post.mockResolvedValueOnce(refused('BACKUP_PASSWORD_UNCHECKED'))
    renderWith(<BackupSettings />, clientFor('UNLOCKED', true))
    await userEvent.type(screen.getByLabelText('Backup password'), BACKUP_PASSWORD)
    await userEvent.type(screen.getByLabelText('Type the backup password again'), BACKUP_PASSWORD)
    await userEvent.click(button('Make a backup'))
    expect(await screen.findByRole('alert')).toHaveTextContent(/opened with its recovery key/)
  })

  it('asks for the book’s password too in server mode, and sends it', async () => {
    post.mockResolvedValueOnce(refused('UNLOCK_FAILED'))
    post.mockResolvedValueOnce(refused('BACKUP_FAILED'))
    renderWith(<BackupSettings />, clientFor('UNLOCKED', true, true, true))
    await userEvent.type(screen.getByLabelText('Backup password'), BACKUP_PASSWORD)
    await userEvent.type(screen.getByLabelText('Type the backup password again'), BACKUP_PASSWORD)
    expect(button('Make a backup')).toBeDisabled()
    const own = screen.getByLabelText('Password of the book you have open')
    expect(own).toHaveAttribute('autocomplete', 'new-password')
    await userEvent.type(own, OWN_PASSWORD)
    await userEvent.click(button('Make a backup'))
    expect(await screen.findByRole('alert')).toHaveTextContent(
      /not the password of the book you have open/,
    )
    expect(post.mock.calls[0][1]).toMatchObject({
      body: { backupPassword: BACKUP_PASSWORD, password: OWN_PASSWORD },
    })
    // Only what was wrong is typed again.
    expect(own).toHaveValue('')
    expect(screen.getByLabelText('Backup password')).toHaveValue(BACKUP_PASSWORD)
    await userEvent.type(own, OWN_PASSWORD)
    await userEvent.click(button('Make a backup'))
    expect(await screen.findByText(/backup could not be made/)).toBeInTheDocument()
  })

  it('asks for no book password in server mode when the book has none', () => {
    renderWith(<BackupSettings />, clientFor('UNLOCKED', false, true, true))
    expect(screen.queryByLabelText('Password of the book you have open')).toBeNull()
  })

  it('asks for no password in a window that may not send secrets', () => {
    renderWith(<BackupSettings />, clientFor('UNLOCKED', true, false))
    expect(screen.getByTestId('secrets-blocked')).toBeInTheDocument()
    expect(screen.queryByLabelText('Backup password')).toBeNull()
    expect(screen.queryByRole('button', { name: 'Restore from a backup' })).toBeNull()
  })
})

describe('exporting the book', () => {
  const EXPORT_PASSWORD = 'CANARY_EXPORT_PASSWORD_51f0'

  async function fillExport() {
    await userEvent.click(button('Export this book'))
    await userEvent.type(screen.getByLabelText('Export password'), EXPORT_PASSWORD)
    await userEvent.type(screen.getByLabelText('Type the export password again'), EXPORT_PASSWORD)
  }

  it('says what protects an export against guessing, and what does not', async () => {
    renderWith(<BackupSettings />, clientFor('UNLOCKED', true))
    await userEvent.click(button('Export this book'))
    expect(
      screen.getByText(/only the password's strength protects your records.*scrypt.*Argon2id/),
    ).toBeInTheDocument()
    expect(screen.getByText(/the rows are not encrypted a second time/)).toBeInTheDocument()
    cleanup()
    renderWith(<BackupSettings />, clientFor('UNLOCKED', false))
    await userEvent.click(button('Export this book'))
    expect(screen.getByText(/all that protects it in the export/)).toBeInTheDocument()
    expect(screen.getByText(/Choose a strong export password.*scrypt/)).toBeInTheDocument()
    expect(screen.queryByText(/the rows are not encrypted a second time/)).toBeNull()
  })

  it('sends the export password once it is typed twice, and saves the file', async () => {
    const created = vi.fn(() => 'blob:export')
    vi.stubGlobal('URL', Object.assign(URL, { createObjectURL: created, revokeObjectURL: vi.fn() }))
    let savedAs = ''
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (
      this: HTMLAnchorElement,
    ) {
      savedAs = this.download
    })
    const blob = new Blob(['age'])
    post.mockResolvedValueOnce({ data: blob })
    renderWith(<BackupSettings />, clientFor('UNLOCKED', true))
    await fillExport()
    const again = screen.getByLabelText('Type the export password again')
    await userEvent.type(again, 'x')
    await userEvent.click(button('Make an export'))
    expect(post).not.toHaveBeenCalled()
    await userEvent.type(again, '{Backspace}')
    await userEvent.click(button('Make an export'))

    expect(await screen.findByText(/The export is made/)).toBeInTheDocument()
    expect(post).toHaveBeenCalledWith('/api/book/export', {
      body: { exportPassword: EXPORT_PASSWORD },
      parseAs: 'blob',
    })
    expect(created).toHaveBeenCalledWith(blob)
    expect(savedAs).toMatch(/^money-redux-export-\d{4}-\d\d-\d\d\.age$/)
    expect(screen.getByLabelText('Export password')).toHaveValue('')
    click.mockRestore()
  })

  it.each([
    ['BACKUP_FAILED', /export could not be made/],
    ['BACKUP_TOO_LARGE', /export would be too large/],
    ['BACKUP_PASSWORD_UNCHECKED', /Then make the export/],
    ['BOOK_KEY_FILE_MISSING', /then make the export/],
  ])('says why there is no export (%s)', async (code, text) => {
    post.mockResolvedValueOnce(refused(code))
    renderWith(<BackupSettings />, clientFor('UNLOCKED', true))
    await fillExport()
    await userEvent.click(button('Make an export'))
    expect(await screen.findByRole('alert')).toHaveTextContent(text)
  })

  it('asks for the book’s password too in server mode, and keeps nothing typed on Back', async () => {
    post.mockResolvedValueOnce(refused('UNLOCK_FAILED'))
    renderWith(<BackupSettings />, clientFor('UNLOCKED', true, true, true))
    await fillExport()
    expect(button('Make an export')).toBeDisabled()
    // The first is the backup form's.
    const own = screen.getAllByLabelText('Password of the book you have open')[1]
    await userEvent.type(own, OWN_PASSWORD)
    await userEvent.click(button('Make an export'))
    expect(await screen.findByRole('alert')).toHaveTextContent(
      /not the password of the book you have open.*then make the export/,
    )
    expect(post.mock.calls[0][1]).toMatchObject({
      body: { exportPassword: EXPORT_PASSWORD, password: OWN_PASSWORD },
    })
    await userEvent.click(button('Back'))
    await userEvent.click(button('Export this book'))
    expect(screen.getByLabelText('Export password')).toHaveValue('')
  })
})

describe('restoring over the open book', () => {
  it('needs the confirmation, sends the parts, and reports it once the app is back', async () => {
    let answer: (value: unknown) => void = () => {}
    post.mockReturnValueOnce(new Promise((resolve) => (answer = resolve)))
    const client = renderWith(<GatedBackup />, clientFor('UNLOCKED', false))
    client.setQueryData(['accounts'], ['CANARY_OLD_BOOK'])
    await userEvent.click(button('Restore from a backup'))
    await fillRestore()
    await userEvent.type(screen.getByLabelText('Password of the book in the backup'), PASSWORD)
    expect(button('Restore')).toBeDisabled()
    await userEvent.click(screen.getByLabelText(/the open book will be replaced/))
    await userEvent.click(button('Restore'))

    expect(post.mock.calls[0][0]).toBe('/api/book/restore')
    expect(post.mock.calls[0][1]).toMatchObject({ headers: { 'X-MoneyRedux-Request': 'web' } })
    expect(sentForm()).toEqual({
      backupPassword: BACKUP_PASSWORD,
      password: PASSWORD,
      confirmReplace: 'true',
      file: expect.any(File) as File,
    })
    act(() => applyBookStatus(client, { state: 'REKEYING', encrypted: false }))
    expect(screen.queryByText('Backup')).toBeNull()
    act(() => applyBookStatus(client, { state: 'UNLOCKED', encrypted: true }))
    await act(async () => answer({ data: { state: 'UNLOCKED', encrypted: true } }))
    expect(await screen.findByText(/The backup is restored/)).toBeInTheDocument()
    expect(client.getQueryData(['accounts'])).toBeUndefined()
  })

  it('asks for the open book’s password in server mode, and tells it from the backup’s', async () => {
    post.mockResolvedValueOnce(refused('BOOK_PASSWORD_WRONG'))
    renderWith(<BackupSettings />, clientFor('UNLOCKED', true, true, true))
    await userEvent.click(button('Restore from a backup'))
    expect(screen.getByText(/is kept beside it, in the same folder/)).toBeInTheDocument()
    await fillRestore()
    await userEvent.type(screen.getByLabelText('Password of the book in the backup'), PASSWORD)
    await userEvent.click(screen.getByLabelText(/the open book will be replaced/))
    expect(button('Restore')).toBeDisabled()
    // The first is the backup form's.
    const own = screen.getAllByLabelText('Password of the book you have open')[1]
    await userEvent.type(own, OWN_PASSWORD)
    await userEvent.click(button('Restore'))
    expect(await screen.findByText(/lock the book, then choose/)).toBeInTheDocument()
    expect(sentForm()).toMatchObject({ password: PASSWORD, currentPassword: OWN_PASSWORD })
    expect(own).toHaveValue('')
    expect(screen.getByLabelText('Password of the book in the backup')).toHaveValue(PASSWORD)
  })

  it('drops the old book’s data even when this window missed the screen shown meanwhile', async () => {
    post.mockResolvedValueOnce({ data: { state: 'UNLOCKED', encrypted: false, replacements: 1 } })
    const client = renderWith(<GatedBackup />, clientFor('UNLOCKED', false))
    client.setQueryData(['accounts'], ['CANARY_OLD_BOOK'])
    await userEvent.click(button('Restore from a backup'))
    await fillRestore()
    await userEvent.click(screen.getByLabelText(/the open book will be replaced/))
    await userEvent.click(button('Restore'))
    expect(await screen.findByText(/The backup is restored/)).toBeInTheDocument()
    expect(client.getQueryData(['accounts'])).toBeUndefined()
    // No secret for a book that was not encrypted, and the form is closed.
    expect(sentForm()).not.toHaveProperty('password')
    expect(screen.queryByLabelText(/the open book will be replaced/)).toBeNull()
  })

  it('says after the app is back that the book is as it was, when the restore failed', async () => {
    let answer: (value: unknown) => void = () => {}
    post.mockReturnValueOnce(new Promise((resolve) => (answer = resolve)))
    const client = renderWith(<GatedBackup />, clientFor('UNLOCKED', false))
    await userEvent.click(button('Restore from a backup'))
    await fillRestore()
    await userEvent.click(screen.getByLabelText(/the open book will be replaced/))
    await userEvent.click(button('Restore'))
    act(() => applyBookStatus(client, { state: 'REKEYING', encrypted: false }))
    await act(async () => answer(refused('RESTORE_FAILED')))
    act(() => applyBookStatus(client, { state: 'UNLOCKED', encrypted: false }))
    expect(await screen.findByText(/could not be restored/)).toBeInTheDocument()
  })
})

describe('restoring over a locked book', () => {
  it('is offered by the unlock screen, asks for no password of the locked book, and opens the restored one', async () => {
    post.mockResolvedValueOnce(refused('RESTORE_FAILED'))
    post.mockResolvedValueOnce({ data: { state: 'UNLOCKED', encrypted: true, replacements: 1 } })
    const client = renderWith(<UnlockPage />, clientFor('LOCKED', true, true, true))
    await userEvent.type(screen.getByLabelText('Password'), OWN_PASSWORD)
    await userEvent.click(button('Restore from a backup'))
    expect(screen.getByText(/The locked book is not changed or deleted/)).toBeInTheDocument()
    expect(screen.queryByLabelText('Password of the book you have open')).toBeNull()
    await fillRestore()
    await userEvent.type(screen.getByLabelText('Password of the book in the backup'), PASSWORD)
    expect(button('Restore')).toBeDisabled()
    await userEvent.click(screen.getByLabelText(/the locked book will be set aside/))
    await userEvent.click(button('Restore'))
    // The form stays, so it says what happened.
    expect(await screen.findByText(/could not be restored/)).toBeInTheDocument()
    await userEvent.click(button('Restore'))
    await waitFor(() =>
      expect(client.getQueryData(BOOK_STATE_KEY)).toMatchObject({ state: 'UNLOCKED' }),
    )
    expect(sentForm(1)).toEqual({
      backupPassword: BACKUP_PASSWORD,
      password: PASSWORD,
      confirmReplace: 'locked',
      file: expect.any(File) as File,
    })
  })

  it('goes back to the unlock screen, with nothing typed kept', async () => {
    renderWith(<UnlockPage />, clientFor('LOCKED', true))
    await userEvent.type(screen.getByLabelText('Password'), OWN_PASSWORD)
    await userEvent.click(button('Restore from a backup'))
    await userEvent.click(button('Back'))
    expect(screen.getByLabelText('Password')).toHaveValue('')
  })

  it('is not offered in a window that may not send secrets', () => {
    renderWith(<UnlockPage />, clientFor('LOCKED', true, false))
    expect(screen.queryByRole('button', { name: 'Restore from a backup' })).toBeNull()
  })
})

describe('restoring over a damaged book', () => {
  it('says the book cannot be opened, with its code, and offers a restore', () => {
    renderWith(<DamagedBookPage />, clientFor('DAMAGED', false))
    expect(screen.getByRole('heading', { name: 'Your book cannot be opened' })).toBeInTheDocument()
    expect(screen.getByText(/BOOK_DAMAGED/)).toBeInTheDocument()
    expect(button('Restore from a backup')).toBeInTheDocument()
  })

  it('needs the confirmation, confirms a damaged book, and opens the restored one', async () => {
    post.mockResolvedValueOnce(refused('BACKUP_PASSWORD_WRONG'))
    post.mockResolvedValueOnce({ data: { state: 'UNLOCKED', encrypted: true, replacements: 1 } })
    const client = renderWith(<DamagedBookPage />, clientFor('DAMAGED', false, true, true))
    await userEvent.click(button('Restore from a backup'))
    expect(screen.queryByLabelText('Password of the book you have open')).toBeNull()
    await fillRestore()
    await userEvent.type(screen.getByLabelText('Password of the book in the backup'), PASSWORD)
    expect(button('Restore')).toBeDisabled()
    await userEvent.click(screen.getByLabelText(/the damaged file will be set aside/))
    await userEvent.click(button('Restore'))
    // The form stays, so it says what happened.
    expect(await screen.findByText("That is not the backup's password.")).toBeInTheDocument()
    await userEvent.type(screen.getByLabelText('Backup password'), BACKUP_PASSWORD)
    await userEvent.click(button('Restore'))
    await waitFor(() =>
      expect(client.getQueryData(BOOK_STATE_KEY)).toMatchObject({ state: 'UNLOCKED' }),
    )
    expect(sentForm(1)).toEqual({
      backupPassword: BACKUP_PASSWORD,
      password: PASSWORD,
      confirmReplace: 'damaged',
      file: expect.any(File) as File,
    })
  })

  it('is not offered in a window that may not send secrets', () => {
    renderWith(<DamagedBookPage />, clientFor('DAMAGED', false, false))
    expect(screen.queryByRole('button', { name: 'Restore from a backup' })).toBeNull()
  })
})

describe('restoring with no book', () => {
  it('says above every page that the key file is still to be finished', async () => {
    post.mockResolvedValueOnce(refused('RESTORE_KEY_FILE_PENDING'))
    renderWith(
      <>
        <RestorePendingNotice />
        <SetupPage />
      </>,
      clientFor('NO_BOOK', false),
    )
    await userEvent.click(button('Restore from a backup'))
    await fillRestore()
    await userEvent.click(button('Restore'))
    expect(await screen.findByRole('alert')).toHaveTextContent(/start it again to finish/)
  })

  it('is offered by the setup screen, and opens the restored book', async () => {
    post.mockResolvedValueOnce({ data: { state: 'UNLOCKED', encrypted: true } })
    const client = renderWith(<SetupPage />, clientFor('NO_BOOK', false))
    await userEvent.click(button('Restore from a backup'))
    expect(screen.queryByLabelText(/the open book will be replaced/)).toBeNull()
    await fillRestore()
    await userEvent.click(button('Use its recovery key instead'))
    await userEvent.type(
      screen.getByLabelText('Recovery key of the book in the backup'),
      ` ${KEY} `,
    )
    await userEvent.click(button('Restore'))
    await waitFor(() =>
      expect(client.getQueryData(BOOK_STATE_KEY)).toMatchObject({ state: 'UNLOCKED' }),
    )
    expect(sentForm()).toEqual({
      backupPassword: BACKUP_PASSWORD,
      recoveryKey: KEY,
      file: expect.any(File) as File,
    })
  })

  it('tells a wrong backup password from a wrong book password, and keeps the rest', async () => {
    post.mockResolvedValueOnce(refused('BACKUP_PASSWORD_WRONG'))
    post.mockResolvedValueOnce(refused('UNLOCK_FAILED'))
    post.mockResolvedValueOnce(refused('BACKUP_KEY_FILE_INVALID'))
    renderWith(<SetupPage />, clientFor('NO_BOOK', false))
    await userEvent.click(button('Restore from a backup'))
    await fillRestore()
    await userEvent.type(screen.getByLabelText('Password of the book in the backup'), PASSWORD)
    await userEvent.click(button('Restore'))
    expect(await screen.findByText("That is not the backup's password.")).toBeInTheDocument()
    expect(screen.getByLabelText('Backup password')).toHaveValue('')
    expect(screen.getByLabelText('Password of the book in the backup')).toHaveValue(PASSWORD)

    await userEvent.type(screen.getByLabelText('Backup password'), BACKUP_PASSWORD)
    await userEvent.click(button('Restore'))
    expect(await screen.findByText(/The backup password is right, but/)).toBeInTheDocument()
    expect(screen.getByLabelText('Backup password')).toHaveValue(BACKUP_PASSWORD)
    expect(screen.getByLabelText('Password of the book in the backup')).toHaveValue('')

    await userEvent.click(button('Restore'))
    expect(await screen.findByText(/Use its recovery key instead\./)).toBeInTheDocument()
  })
})
