import { useMutation, useQueryClient } from '@tanstack/react-query'
import { api } from '../api/client'
import { apiError } from '../api/errors'
import { REQUEST_HEADER } from '../importer/useImport'
import {
  ALWAYS,
  BOOK_STATE_KEY,
  KEY_CHANGE,
  saveFile,
  type Secret,
  SECRET_MUTATION,
  setRekeyDone,
  useKnownBookState,
  useStateChange,
} from './useBook'

/** A file that holds the whole book: a full backup, or an export as JSON. */
export type CopyKind = 'backup' | 'export'

/** The name such a file is saved under: its day, and never the book's own name. */
export function copyFileName(kind: CopyKind, now: Date) {
  const two = (n: number) => String(n).padStart(2, '0')
  const day = `${now.getFullYear()}-${two(now.getMonth() + 1)}-${two(now.getDate())}`
  return `money-redux-${kind}-${day}.age`
}

export interface CopyRequest {
  /** What the file is to be opened with: the backup password or the export password. */
  filePassword: Secret
  /** The book's own, where it is asked for ({@link useBookPasswordAsked}). */
  password?: Secret
}

/**
 * Whether a backup, an export, and a restore over the open book, need its password typed again: in server mode,
 * the only one with a sign-in, where an open book is open to everyone who is signed in. A book that
 * is not encrypted has none.
 */
export function useBookPasswordAsked(): boolean {
  const book = useKnownBookState()
  return book?.signedIn === true && book.encrypted === true
}

/**
 * Makes a full backup or a JSON export with its own password (docs/schema-design.md D13), and saves
 * it as a file.
 */
export function useMakeCopy(kind: CopyKind) {
  return useMutation({
    ...ALWAYS,
    ...SECRET_MUTATION,
    mutationFn: async ({ filePassword, password }: CopyRequest) => {
      const own = { password: password?.take() }
      const { data, error } =
        kind === 'backup'
          ? await api.POST('/api/book/backup', {
              body: { backupPassword: filePassword.take(), ...own },
              parseAs: 'blob',
            })
          : await api.POST('/api/book/export', {
              body: { exportPassword: filePassword.take(), ...own },
              parseAs: 'blob',
            })
      if (error || !data) throw apiError(error)
      saveFile(data as unknown as Blob, copyFileName(kind, new Date()))
    },
  })
}

/** What is at the book's place when a backup is restored. */
export type RestoreOver = 'nothing' | 'open' | 'locked' | 'damaged'

export interface RestoreRequest {
  file: File
  backupPassword: Secret
  /** What opens the book in the backup; neither for a book that was not encrypted. */
  secret?: { password: Secret } | { recoveryKey: Secret }
  /** The open book's own, where it is asked for ({@link useBookPasswordAsked}). */
  currentPassword?: Secret
  /** The book the user has confirmed is replaced, or that there is none. */
  over: RestoreOver
}

/**
 * Restores a backup or an export. The server checks all of it before a book is replaced. Over an open one, the
 * window then shows the screen that says the book cannot be used, which unmounts the form, so what
 * came of it is recorded for Settings to report ({@link setRekeyDone}).
 */
export function useRestore() {
  const client = useQueryClient()
  return useStateChange(async (request: RestoreRequest) => {
    const { file, backupPassword, secret, currentPassword, over } = request
    const form = new FormData()
    form.append('backupPassword', backupPassword.take())
    if (secret && 'password' in secret) form.append('password', secret.password.take())
    if (secret && 'recoveryKey' in secret) form.append('recoveryKey', secret.recoveryKey.take())
    if (currentPassword) form.append('currentPassword', currentPassword.take())
    // Only the book in this state: another may have been put there since.
    if (over !== 'nothing') form.append('confirmReplace', over === 'open' ? 'true' : over)
    // The file goes last: the server reads the other parts first.
    form.append('file', file)
    const { data, error } = await api.POST('/api/book/restore', {
      // The header keeps another site's page from posting here.
      headers: { [REQUEST_HEADER]: 'web' },
      body: {},
      bodySerializer: () => form,
    })
    if (error || !data) {
      const failure = apiError(error)
      if (failure.code === 'RESTORE_KEY_FILE_PENDING') {
        setRekeyDone('restorePending')
        // The book is another one all the same: ask, in case this window heard nothing of it.
        void client.invalidateQueries({ queryKey: BOOK_STATE_KEY })
      } else if (over === 'open' && failure.code === 'RESTORE_FAILED') setRekeyDone('restoreFailed')
      throw failure
    }
    if (over !== 'nothing') setRekeyDone('restored')
    return data
  }, KEY_CHANGE)
}
