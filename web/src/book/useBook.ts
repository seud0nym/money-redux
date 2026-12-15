import { type QueryClient, useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useSyncExternalStore } from 'react'
import { api } from '../api/client'
import { apiError } from '../api/errors'
import type { components } from '../api/schema'

export type BookStatus = components['schemas']['BookStatus']

/** The query key of the book's state. Every other query holds book data. */
export const BOOK_STATE_KEY = ['book-state']

/** The name the recovery key's text download always has: never the book's own name. */
export const RECOVERY_KEY_FILE = 'money-redux-recovery-key.txt'

/** Below this many characters the setup screen warns that the password is weak; it never refuses. */
export const STRONG_PASSWORD_LENGTH = 12

/** Whether the book has no book data in the window: anything but an open book. */
function closed(status: BookStatus | undefined) {
  return status?.state !== 'UNLOCKED'
}

/**
 * Takes a new book state. When the book closes (locked, or re-keying), every cached query of book
 * data is dropped, so a locked window keeps none of it. When it opens, everything is fetched afresh.
 */
export function applyBookStatus(client: QueryClient, status: BookStatus) {
  const before = client.getQueryData<BookStatus>(BOOK_STATE_KEY)
  client.setQueryData(BOOK_STATE_KEY, status)
  const others = {
    predicate: (q: { queryKey: readonly unknown[] }) => q.queryKey[0] !== BOOK_STATE_KEY[0],
  }
  if (closed(status)) client.removeQueries(others)
  else if (before && closed(before)) void client.invalidateQueries(others)
}

/** Where the book stands: which screen the window shows. Kept current by the WebSocket. */
export function useBookState() {
  return useQuery({
    queryKey: BOOK_STATE_KEY,
    queryFn: async () => {
      const { data, error } = await api.GET('/api/book/state')
      if (error || !data) throw apiError(error)
      return data
    },
  })
}

/**
 * The book's state as the gate last fetched it, without fetching: for the parts of the app the gate
 * shows only once the book is open (the shell, settings). Undefined outside the gate.
 */
export function useKnownBookState(): BookStatus | undefined {
  const client = useQueryClient()
  return useSyncExternalStore(
    (onChange) => client.getQueryCache().subscribe(onChange),
    () => client.getQueryData<BookStatus>(BOOK_STATE_KEY),
  )
}

/**
 * A password or recovery key handed to a mutation. The mutation cache keeps a mutation's variables,
 * so a secret goes in this box, which the request empties: the cache then holds an empty box, not
 * the text.
 */
export class Secret {
  #value: string | undefined

  constructor(value: string) {
    this.#value = value
  }

  /** The text, once; the box is empty afterwards. */
  take(): string {
    const value = this.#value ?? ''
    this.#value = undefined
    return value
  }
}

/** Options for a mutation that carries a secret: forgotten as soon as nothing shows it. */
const SECRET_MUTATION = { gcTime: 0 }

/** A mutation whose answer is the new book state. */
function useStateChange<T>(send: (input: T) => Promise<BookStatus>, options = {}) {
  const client = useQueryClient()
  return useMutation({
    ...options,
    mutationFn: send,
    onSuccess: (status) => applyBookStatus(client, status),
  })
}

/** Unlocks with the password, or with the recovery key. */
export function useUnlock() {
  return useStateChange(async (input: { password: Secret } | { recoveryKey: Secret }) => {
    const body =
      'password' in input
        ? { password: input.password.take() }
        : { recoveryKey: input.recoveryKey.take() }
    const { data, error } = await api.POST('/api/book/unlock', { body })
    if (error || !data) throw apiError(error)
    return data
  }, SECRET_MUTATION)
}

/** Lock now: closes the book and shows the unlock screen in every window. */
export function useLock() {
  return useStateChange(async () => {
    const { data, error } = await api.POST('/api/book/lock')
    if (error || !data) throw apiError(error)
    return data
  })
}

/**
 * Setup, step 1: the password chosen; answers the recovery key, which the caller copies into
 * component state and then resets the mutation, so the mutation cache does not keep it.
 */
export function useBeginSetup() {
  return useMutation({
    ...SECRET_MUTATION,
    mutationFn: async (password: Secret) => {
      const { data, error } = await api.POST('/api/book/setup/key', {
        body: { password: password.take() },
      })
      if (error || !data?.recoveryKey) throw apiError(error)
      return data.recoveryKey
    },
  })
}

/** Setup, step 2: the recovery key's last group typed back; makes the encrypted book. */
export function useFinishSetup() {
  return useStateChange(async (lastGroup: string) => {
    const { data, error } = await api.POST('/api/book/setup/encrypted', { body: { lastGroup } })
    if (error || !data) throw apiError(error)
    return data
  })
}

/** Setup without a password, once the user has confirmed the risk. */
export function useSetupPlain() {
  return useStateChange(async () => {
    const { data, error } = await api.POST('/api/book/setup/plain', {
      body: { confirmNotEncrypted: true },
    })
    if (error || !data) throw apiError(error)
    return data
  })
}

/**
 * Show recovery key: the password typed again. The caller copies the answer into component state
 * and then resets the mutation, as for {@link useBeginSetup}.
 */
export function useShowRecoveryKey() {
  return useMutation({
    ...SECRET_MUTATION,
    mutationFn: async (password: Secret) => {
      const { data, error } = await api.POST('/api/book/recovery-key', {
        body: { password: password.take() },
      })
      if (error || !data?.recoveryKey || !data.hex) throw apiError(error)
      return { recoveryKey: data.recoveryKey, hex: data.hex }
    },
  })
}

/**
 * Saves the recovery key as a text file, made in the browser from what the screen already holds: a
 * `Blob` under the fixed name {@link RECOVERY_KEY_FILE}. Nothing is sent or stored.
 */
export function downloadRecoveryKey(text: string) {
  const url = URL.createObjectURL(new Blob([text], { type: 'text/plain;charset=utf-8' }))
  const link = document.createElement('a')
  link.href = url
  link.download = RECOVERY_KEY_FILE
  document.body.appendChild(link)
  link.click()
  link.remove()
  URL.revokeObjectURL(url)
}
