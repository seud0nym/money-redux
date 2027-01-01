import {
  type QueryClient,
  useIsMutating,
  useMutation,
  useQuery,
  useQueryClient,
} from '@tanstack/react-query'
import { useEffect, useSyncExternalStore } from 'react'
import { useNavigate } from 'react-router-dom'
import { api } from '../api/client'
import { ApiError, apiError } from '../api/errors'
import type { components } from '../api/schema'
import { bookForgottenLater, bookKey, noteShownBook, shownBook, turnToBook } from '../api/whichBook'

/**
 * The state as unlock, lock, setup and the WebSocket give it. Without `recoveryKeyPending` there is
 * no recovery key to confirm, without `stateNumber` no missed lock is seen by it, without
 * `newBook` the book has its name and base currency, and without `plainCopyLeft` no unencrypted copy
 * of it is known to be beside it.
 */
export type BookStatus = Omit<components['schemas']['BookStatus'], Defaulted> &
  Partial<Pick<components['schemas']['BookStatus'], Defaulted>>
type Defaulted =
  | 'newBook'
  | 'passwordChanges'
  | 'plainCopyLeft'
  | 'recoveryKeyPending'
  | 'replacements'
  | 'stateNumber'

/**
 * The state as the window holds it: {@link BookStatus}, plus whether this window may send a password
 * or key, whether it is signed in and whether with a password of the app's, as only server mode asks (from `GET /api/book/state`; unknown
 * until that has answered).
 */
export type BookView = BookStatus & {
  id?: components['schemas']['BookStateView']['id']
  secretsAllowed?: components['schemas']['BookStateView']['secretsAllowed']
  signedIn?: components['schemas']['BookStateView']['signedIn']
  hasSignInPassword?: components['schemas']['BookStateView']['hasSignInPassword']
}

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

/** Whether the book open now is another than the one this window knew: a restore replaced it. */
function replaced(before: BookStatus | undefined, now: BookStatus) {
  return before !== undefined && (before.replacements ?? 0) !== (now.replacements ?? 0)
}

/**
 * Whether the open book closed since this window last knew its state, without the window hearing of
 * it: the state's number moved by more than the one step from a closed book to an open one. The
 * server increases it on every lock and unlock, and a restart, which closes the book too, moves it.
 */
function missedClose(before: BookStatus | undefined, now: BookStatus) {
  if (before?.stateNumber === undefined || now.stateNumber === undefined) return false
  return !closed(now) && now.stateNumber !== before.stateNumber + (closed(before) ? 1 : 0)
}

/** Every query but the book's state: all of them hold book data. */
const BOOK_DATA = {
  predicate: (q: { queryKey: readonly unknown[] }) => q.queryKey[0] !== BOOK_STATE_KEY[0],
}

/** Drops the book data the window holds: its queries, and the mutations with what they sent. */
function dropBookData(client: QueryClient) {
  client.removeQueries(BOOK_DATA)
  client.getMutationCache().clear()
}

/**
 * When the book is closed (locked, damaged, re-keying, not open at all, or none), drops every cached query of book data, so a
 * locked window keeps none of it. While there was no book there is none to drop: what is cached then
 * is the setup screen's import, which stays; so does the list of books, shown while none is open. As it closes, it also drops the mutations, which keep what they
 * sent and what came back (an entry saved, a payee named). A mutation still running is then in no
 * cache, and nothing shows it once the window turns to the unlock screen. An open book that a restore
 * replaced, or that was locked and unlocked again, while this window heard nothing is forgotten in
 * the same way; the gate then makes the app's screens afresh, so none keeps the old values in a form.
 */
function forgetBookData(client: QueryClient, before: BookStatus | undefined, now: BookStatus) {
  if (!closed(now)) {
    if (replaced(before, now) || missedClose(before, now)) dropBookData(client)
    return
  }
  if (
    (now.state === 'NO_BOOK' || now.state === 'CLOSED') &&
    (!before || before.state === now.state)
  )
    return
  client.removeQueries(BOOK_DATA)
  if (before && !closed(before)) client.getMutationCache().clear()
}

/**
 * The window has been out of the server's reach for so long that the book may have been locked
 * meanwhile: treats it as closed. While there is no open book there is nothing to drop, and what the
 * setup screen's import holds stays, as in {@link forgetBookData}.
 */
export function forgetUnreachableBook(client: QueryClient) {
  if (!closed(client.getQueryData<BookView>(BOOK_STATE_KEY))) dropBookData(client)
}

/**
 * How many states each client has been given by {@link applyBookStatus}. A state fetch that a newer
 * state overtook while it was on its way keeps the newer one: its answer was read before it.
 */
const pushes = new WeakMap<QueryClient, number>()

/**
 * Takes a new book state, from a mutation or the WebSocket. When the book closes, its data goes
 * ({@link forgetBookData}); when it opens, or a new book gets its base currency and starter data,
 * everything is fetched afresh. A password changed in any window may have stopped sign-in passwords
 * from unlocking the book, so that is asked again. Whether secrets may be sent and someone is signed
 * in are properties of this window, not of the book, so they are kept.
 */
export function applyBookStatus(client: QueryClient, status: BookStatus) {
  pushes.set(client, (pushes.get(client) ?? 0) + 1)
  const before = client.getQueryData<BookView>(BOOK_STATE_KEY)
  const view: BookView = {
    ...status,
    secretsAllowed: before?.secretsAllowed,
    signedIn: before?.signedIn,
    hasSignInPassword: before?.hasSignInPassword,
  }
  client.setQueryData(BOOK_STATE_KEY, view)
  forgetBookData(client, before, view)
  if (!closed(view) && before && (closed(before) || (before.newBook && !view.newBook)))
    void client.invalidateQueries(BOOK_DATA)
  else if (before && before.passwordChanges !== view.passwordChanges)
    void client.invalidateQueries({ queryKey: SIGN_IN_UNLOCK_KEY })
}

/** What a window that shows the list of books has for a state. */
function noBookShown(books: BookList): BookView {
  // Only server mode has several books open, and it is used signed in.
  return {
    state: 'CLOSED',
    encrypted: false,
    secretsAllowed: false,
    signedIn: !books.oneAtATime,
  }
}

/**
 * Asks for the state of the book this window shows. If it does not know which, the server answers for
 * the only one there is; if there are more, the window turns to the one used last, or to the list. If
 * the server no longer has the book it knew, it starts as a new window does.
 *
 * @param onBookGone called in that case, before the window turns: its address may be of something in
 *   that book
 */
async function fetchBookState(onBookGone?: () => void) {
  const sessionEnded = bookForgottenLater()
  const { data, error } = await api.GET('/api/book/state')
  if (sessionEnded()) throw new ApiError('UNAUTHORIZED')
  if (data) {
    noteShownBook(data.id)
    return data
  }
  const failure = apiError(error)
  if (failure.code === 'NOT_FOUND' && shownBook()) {
    onBookGone?.()
    turnToBook(undefined)
  } else if (failure.code === 'BOOK_NOT_NAMED') {
    const { current } = await fetchBooks()
    if (sessionEnded()) throw new ApiError('UNAUTHORIZED')
    turnToBook(current ?? null)
  }
  // Where the window has turned, the gate starts afresh and asks again.
  throw failure
}

export type BookList = {
  books: BookItem[]
  /** The book a new window shows; none if it shows the list. */
  current?: string | null
  /** Whether opening a book closes the one that is open: standalone. */
  oneAtATime: boolean
  codeNeeded?: boolean
  /** Where the book still to be made will be, if that is not in the app's own folder. */
  newBookFolder?: string | null
}
export type BookItem = {
  id: string
  /** Where it is, if that is not in the app's own folder: standalone. */
  folder?: string | null
  name?: string | null
  state: NonNullable<components['schemas']['ListedBook']['state']>
}

async function fetchBooks(): Promise<BookList> {
  const { data, error } = await api.GET('/api/books')
  if (error || !data) throw apiError(error)
  return data as BookList
}

/** How often the list is read again while it is shown: no message tells of the other books. */
const BOOKS_REFRESH_MS = 5_000

/** The query key of the list of books. */
export const BOOKS_KEY = ['books']

/**
 * Every book the server lists.
 *
 * @param poll whether to keep asking, as a screen that shows the books' states does
 */
export function useBooks({ poll = false } = {}) {
  return useQuery({
    ...ALWAYS,
    queryKey: BOOKS_KEY,
    refetchInterval: poll && BOOKS_REFRESH_MS,
    queryFn: fetchBooks,
  })
}

/** Gives the book this window shows another name. */
export function useRenameBook() {
  const client = useQueryClient()
  return useMutation({
    ...ALWAYS,
    mutationFn: async (name: string) => {
      const { error } = await api.PUT('/api/book/name', { body: { name } })
      if (error) throw apiError(error)
    },
    onSuccess: () => client.invalidateQueries({ queryKey: BOOKS_KEY }),
  })
}

/** What to tell and ask before a book is deleted. */
export function useBookDeletion(id: string) {
  return useQuery({
    ...ALWAYS,
    queryKey: ['book-deletion', id],
    // Asked each time: the book may have been shared, or set aside, since.
    gcTime: 0,
    retry: false,
    refetchOnWindowFocus: false,
    queryFn: async () => {
      const { data, error } = await api.GET('/api/books/{id}/deletion', {
        params: { path: { id } },
      })
      if (error || !data) throw apiError(error)
      return data
    },
  })
}

/**
 * Whether a book was taken off the list with some of its files not yet deleted. Kept outside the
 * screens: deleting the book a window shows makes all of them afresh.
 */
let deletionPending = false
const pendingListeners = new Set<() => void>()

export function setDeletionPending(pending: boolean) {
  deletionPending = pending
  pendingListeners.forEach((l) => l())
}

export function useDeletionPending(): boolean {
  return useSyncExternalStore(
    (l) => {
      pendingListeners.add(l)
      return () => pendingListeners.delete(l)
    },
    () => deletionPending,
  )
}

/**
 * Runs what takes a book off the list. If it was the one this window shows, the window turns to the
 * list: here and not in a callback, as the server closes the book's windows meanwhile, and the
 * screen that asked may be gone by the time it answers.
 */
function useTakeOffList<T extends { id: string }>(send: (input: T) => Promise<void>, options = {}) {
  const client = useQueryClient()
  const navigate = useNavigate()
  return useMutation({
    ...ALWAYS,
    ...options,
    mutationFn: async (input: T) => {
      const shown = input.id === shownBook()
      const gone = () => {
        // The window may have turned by itself meanwhile: a book it has found since is left.
        const now = shownBook()
        if (!shown || (now && now !== input.id)) return
        void navigate('/', { replace: true })
        turnToBook(null, true)
      }
      try {
        await send(input)
      } catch (e) {
        if (e instanceof ApiError && e.code === 'BOOK_DELETE_PENDING') {
          setDeletionPending(true)
          gone()
        }
        throw e
      }
      gone()
    },
    onSettled: () => client.invalidateQueries({ queryKey: BOOKS_KEY }),
  })
}

/** Deletes a book for good, with its name as typed and, if it needs one, its password. */
export function useDeleteBook() {
  return useTakeOffList(
    async ({ id, name, password }: { id: string; name?: string; password?: Secret }) => {
      const { error } = await api.POST_OUTLIVING_BOOK('/api/books/{id}/delete', {
        params: { path: { id } },
        body: { name, password: password?.take() },
      })
      if (error) throw apiError(error)
    },
    SECRET_MUTATION,
  )
}

/** Standalone: takes a book off the list, and leaves its files alone. */
export function useForgetBook() {
  return useTakeOffList(async ({ id }: { id: string }) => {
    const { error } = await api.POST_OUTLIVING_BOOK('/api/books/{id}/forget', {
      params: { path: { id } },
    })
    if (error) throw apiError(error)
  })
}

/** Shows a book in this window; in standalone it is opened first, in place of the one that is open. */
export function useShowBook() {
  const client = useQueryClient()
  const navigate = useNavigate()
  return useMutation({
    ...ALWAYS,
    mutationFn: async ({ id, open, to }: { id: string; open: boolean; to?: string }) => {
      if (open) {
        const { error } = await api.POST('/api/books/{id}/open', { params: { path: { id } } })
        if (error) throw apiError(error)
      }
      // The address may be of something in the last book.
      if (to !== undefined) void navigate(to, { replace: true })
      else if (id !== shownBook()) void navigate('/', { replace: true })
      turnToBook(id, true)
    },
    onError: () => client.invalidateQueries({ queryKey: BOOKS_KEY }),
  })
}

/**
 * Closes the book this window shows, and turns to the list: in standalone in every window, on a
 * server only for whoever is signed in, whose next sign-in then shows the list too.
 */
export function useCloseBook() {
  const navigate = useNavigate()
  return useMutation({
    ...ALWAYS,
    mutationFn: async () => {
      const id = shownBook()
      if (!id) throw new ApiError('NOT_FOUND')
      const { error } = await api.POST('/api/books/{id}/close', { params: { path: { id } } })
      if (error) throw apiError(error)
      void navigate('/', { replace: true })
      turnToBook(null, true)
    },
  })
}

/**
 * Begins another book, and shows it: the gate then goes through setup, as for the first one. In
 * standalone the open book is closed.
 */
export function useAddBook() {
  const client = useQueryClient()
  const navigate = useNavigate()
  return useMutation({
    ...ALWAYS,
    mutationFn: async () => {
      const { data, error } = await api.POST('/api/books')
      if (error || !data?.id) throw apiError(error)
      void navigate('/', { replace: true })
      turnToBook(data.id, true)
    },
    onError: () => client.invalidateQueries({ queryKey: BOOKS_KEY }),
  })
}

/** What the user is asked for a file or folder for: to open a book, to find one, or to make one. */
export type PlaceWanted =
  { what: 'open' } | { what: 'find'; book: Pick<BookItem, 'id' | 'name'> } | { what: 'make' }

export type FileChoice = {
  id: string
  state: NonNullable<components['schemas']['FileChoice']['state']>
  folder?: string | null
  risk?: components['schemas']['FileChoice']['risk'] | null
}

/** How often the app is asked whether the user has chosen: the dialog may stay open for long. */
const CHOICE_REFRESH_MS = 500

/**
 * Standalone: has the app show the system's dialog, and waits for what the user does there. The app
 * keeps the path, and gives the folder to show. Once the signal is aborted, it closes the dialog, as
 * if the user had cancelled it there.
 */
export function useChoosePlace() {
  return useMutation({
    ...ALWAYS,
    mutationFn: async ({
      wanted,
      signal,
    }: {
      wanted: PlaceWanted
      signal: AbortSignal
    }): Promise<FileChoice> => {
      const { data, error } = await api.POST('/api/file-choices', {
        body: { kind: wanted.what === 'make' ? 'FOLDER' : 'BOOK' },
      })
      if (error || !data?.id) throw apiError(error)
      const id = data.id
      const params = { path: { id } }
      const cancel = () => api.POST('/api/file-choices/{id}/cancel', { params })
      let choice = data as FileChoice
      while (choice.state === 'ASKING') {
        await pause(CHOICE_REFRESH_MS, signal)
        if (signal.aborted) {
          const { error } = await cancel()
          if (error) throw apiError(error)
          return { ...choice, state: 'CANCELLED' }
        }
        try {
          const answer = await api.GET('/api/file-choices/{id}', { params })
          if (answer.error || !answer.data) throw apiError(answer.error)
          choice = answer.data as FileChoice
        } catch (e) {
          // Nobody would wait for the dialog any more, and no other could be shown beside it. This
          // may fail for the same reason, which is what the user is told.
          await cancel().catch(() => undefined)
          throw e
        }
      }
      if (choice.state === 'FAILED') throw new ApiError('FILE_DIALOG_FAILED')
      return choice
    },
  })
}

/** Waits this long, or until the signal is aborted. */
function pause(ms: number, signal: AbortSignal) {
  return new Promise<void>((resolve) => {
    if (signal.aborted) return resolve()
    const done = () => {
      clearTimeout(timer)
      signal.removeEventListener('abort', done)
      resolve()
    }
    const timer = setTimeout(done, ms)
    signal.addEventListener('abort', done)
  })
}

/**
 * Standalone: opens, finds or begins a book at the place the user chose, in place of the open book,
 * and shows it.
 */
export function useChosenPlace() {
  const client = useQueryClient()
  const navigate = useNavigate()
  return useMutation({
    ...ALWAYS,
    mutationFn: async ({
      wanted,
      choice,
      withoutKeyFile,
    }: {
      wanted: PlaceWanted
      choice: string
      withoutKeyFile?: boolean
    }) => {
      const send = () => {
        if (wanted.what === 'make') return api.POST('/api/books/in-folder', { body: { choice } })
        const body = { choice, withoutKeyFile }
        if (wanted.what === 'open') return api.POST('/api/books/from-file', { body })
        const params = { path: { id: wanted.book.id } }
        return api.POST('/api/books/{id}/found', { params, body })
      }
      const { data, error } = await send()
      if (error || !data?.id) throw apiError(error)
      // Here and not in a callback: the server has closed the other book's windows by now, and the
      // screen that asked may be gone.
      void navigate('/', { replace: true })
      turnToBook(data.id, true)
    },
    onError: () => client.invalidateQueries({ queryKey: BOOKS_KEY }),
  })
}

/** Gives up a book begun with {@link useAddBook} and not finished, and shows the list. */
export function useGiveUpBook() {
  const client = useQueryClient()
  return useMutation({
    ...ALWAYS,
    mutationFn: async (id: string) => {
      const { error } = await api.POST('/api/books/{id}/cancel', { params: { path: { id } } })
      if (error) throw apiError(error)
      turnToBook(null, true)
    },
    // Such as one that another window has finished: the list then has it.
    onError: () => client.invalidateQueries({ queryKey: BOOKS_KEY }),
  })
}

/** Opens again a plain book that did not reopen: it has no password to unlock it with. */
export function useReopen() {
  const client = useQueryClient()
  return useStateChange(
    async () => {
      const { data, error } = await api.POST('/api/book/reopen')
      if (error || !data) throw apiError(error)
      return data
    },
    // Such as one found damaged, which the socket may not have told yet.
    { onError: () => client.invalidateQueries({ queryKey: BOOK_STATE_KEY }) },
  )
}

/**
 * Where the book stands: which screen the window shows. Kept current by the WebSocket; fetched
 * again when a book route answers 423, which drops the book data as the socket would.
 *
 * @param onBookGone see {@link fetchBookState}
 */
export function useBookState(onBookGone?: () => void) {
  const client = useQueryClient()
  return useQuery({
    queryKey: BOOK_STATE_KEY,
    // The server is local or on the LAN: the browser's idea of being offline does not apply.
    networkMode: 'always',
    queryFn: async (): Promise<BookView> => {
      const sent = pushes.get(client) ?? 0
      if (shownBook() === null) return noBookShown(await fetchBooks())
      const data = await fetchBookState(onBookGone)
      const current = client.getQueryData<BookView>(BOOK_STATE_KEY)
      if ((pushes.get(client) ?? 0) !== sent && current) {
        // A newer state arrived meanwhile (a lock over the socket): keep it, with what only this
        // answer says.
        return {
          ...current,
          secretsAllowed: data.secretsAllowed,
          signedIn: data.signedIn,
          hasSignInPassword: data.hasSignInPassword,
        }
      }
      forgetBookData(client, current, data)
      return data
    },
  })
}

/**
 * The book's state as the gate last fetched it, without fetching: for the parts of the app the gate
 * shows only once the book is open (the shell, settings). Undefined outside the gate.
 */
export function useKnownBookState(): BookView | undefined {
  const client = useQueryClient()
  return useSyncExternalStore(
    (onChange) => client.getQueryCache().subscribe(onChange),
    () => client.getQueryData<BookView>(BOOK_STATE_KEY),
  )
}

/**
 * Whether this window must not send a password or key: unless the server has said it may, the
 * screens say so instead of asking for one, so a secret never crosses the network to be refused.
 * Unknown (a socket message before the state route has answered) counts as not allowed.
 */
export function useSecretsBlocked(): boolean {
  return useKnownBookState()?.secretsAllowed !== true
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
export const SECRET_MUTATION = { gcTime: 0 }

/**
 * The mutation key of the changes that can drop or replace the machine wrap: a re-key, removing
 * encryption, a password change, a restore.
 */
const KEY_CHANGE_MUTATION = ['book-key-change']

/** Options of a mutation that re-keys the book, replaces its key file, or replaces the book. */
export const KEY_CHANGE = { ...SECRET_MUTATION, mutationKey: KEY_CHANGE_MUTATION }

/**
 * The server is local or on the LAN, so a request goes even when the browser thinks it is offline:
 * otherwise a mutation would wait, holding its secret, for a network it does not need.
 */
export const ALWAYS = { networkMode: 'always' } as const

/**
 * A mutation whose answer is the new book state. When another state arrived while it was on its way
 * (over the socket), which came last is unknown: the answer is not applied, and the state is fetched
 * from the server, whose answer stands (and drops the book data if the book is closed).
 */
export function useStateChange<T>(send: (input: T) => Promise<BookStatus>, options = {}) {
  const client = useQueryClient()
  return useMutation({
    ...ALWAYS,
    ...options,
    mutationFn: send,
    onMutate: () => pushes.get(client) ?? 0,
    onSuccess: (status, _input, sent) => {
      if ((pushes.get(client) ?? 0) === sent) applyBookStatus(client, status)
      else void client.invalidateQueries({ queryKey: BOOK_STATE_KEY })
    },
  })
}

/**
 * Called by an unlock with the recovery key once its answer is in, with the new state, or with
 * nothing when it failed. It runs within the request, so it is heard even when the socket's status
 * has already taken the unlock screen away.
 */
export type RecoveryAnswered = (status?: BookStatus) => void

/** Unlocks with the password, or with the recovery key. */
export function useUnlock() {
  return useStateChange(
    async (input: { password: Secret } | { recoveryKey: Secret; answered?: RecoveryAnswered }) => {
      const body =
        'password' in input
          ? { password: input.password.take() }
          : { recoveryKey: input.recoveryKey.take() }
      let status: BookStatus | undefined
      try {
        const { data, error } = await api.POST('/api/book/unlock', { body })
        if (error || !data) throw apiError(error)
        status = data
        return data
      } finally {
        if ('recoveryKey' in input) input.answered?.(status)
      }
    },
    SECRET_MUTATION,
  )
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
 * A new recovery key, still to be confirmed, and the id of its issuance. Step 2 sends the id back, so
 * that it finishes the change whose key this window showed, never one begun later in another window.
 */
export interface IssuedKey {
  recoveryKey: string
  issuanceId: string
}

/** What step 2 of a setup, an encrypt or a rotation sends: the key's last group is part of it. */
type Confirmation = { issuanceId: string; lastGroup: string }

/**
 * Setup, step 1: the password chosen; answers the recovery key, which the caller copies into
 * component state and then resets the mutation, so the mutation cache does not keep it.
 */
export function useBeginSetup() {
  return useMutation({
    ...ALWAYS,
    ...SECRET_MUTATION,
    mutationFn: async (password: Secret): Promise<IssuedKey> => {
      const { data, error } = await api.POST('/api/book/setup/key', {
        body: { password: password.take() },
      })
      if (error || !data?.recoveryKey || !data.issuanceId) throw apiError(error)
      return { recoveryKey: data.recoveryKey, issuanceId: data.issuanceId }
    },
  })
}

/**
 * Setup, step 2: the recovery key's last group typed back; makes the encrypted book. The group is
 * part of the key, so the mutation is forgotten as soon as nothing shows it.
 */
export function useFinishSetup() {
  return useStateChange(async ({ issuanceId, lastGroup }: Confirmation) => {
    const { data, error } = await api.POST('/api/book/setup/encrypted', {
      body: { issuanceId, lastGroup },
    })
    if (error || !data) throw apiError(error)
    return data
  }, SECRET_MUTATION)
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

/** The base currencies a new book may take, and the one to offer first. */
export function useNewBook() {
  return useQuery({
    ...ALWAYS,
    queryKey: ['new-book'],
    queryFn: async () => {
      const { data, error } = await api.GET('/api/book/new')
      if (error || !data) throw apiError(error)
      return data
    },
  })
}

/** Gives the open book, which has none yet, its name, base currency and starter data. */
export function useSetUpNewBook() {
  return useStateChange(async (body: { name: string; baseCurrency: string }) => {
    const { data, error } = await api.POST('/api/book/new', { body })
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
    ...ALWAYS,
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
 * The recovery key of the book this window's import made, claimed with the import's token (D18.3).
 * The caller copies the answer into component state and then resets the mutation, as for
 * {@link useBeginSetup}.
 */
export function useClaimRecoveryKey() {
  return useMutation({
    ...ALWAYS,
    ...SECRET_MUTATION,
    mutationFn: async (claimToken: Secret) => {
      const { data, error } = await api.POST('/api/book/recovery-key/claim', {
        body: { claimToken: claimToken.take() },
      })
      if (error || !data?.recoveryKey) throw apiError(error)
      return data.recoveryKey
    },
  })
}

/** Confirms that the recovery key of a book an import made is saved: its last group typed back. */
export function useConfirmRecoveryKey() {
  return useStateChange(async (lastGroup: Secret) => {
    const { data, error } = await api.POST('/api/book/recovery-key/confirm', {
      body: { lastGroup: lastGroup.take() },
    })
    if (error || !data) throw apiError(error)
    return data
  }, SECRET_MUTATION)
}

/**
 * Saves the recovery key as a text file, made in the browser from what the screen already holds: a
 * `Blob` under the fixed name {@link RECOVERY_KEY_FILE}. Nothing is sent or stored.
 */
export function downloadRecoveryKey(text: string) {
  saveText(text, RECOVERY_KEY_FILE)
}

/** Saves text as a file, made in the browser as a `Blob`: nothing is sent or stored. */
function saveText(text: string, name: string) {
  saveFile(new Blob([text], { type: 'text/plain;charset=utf-8' }), name)
}

/** Saves what the page holds as a file, through the browser's own download. */
export function saveFile(content: Blob, name: string) {
  const url = URL.createObjectURL(content)
  const link = document.createElement('a')
  link.href = url
  link.download = name
  document.body.appendChild(link)
  link.click()
  link.remove()
  URL.revokeObjectURL(url)
}

/**
 * Encrypt this book, step 1: the password chosen; answers the recovery key, which the caller copies
 * into component state and then resets the mutation, as for {@link useBeginSetup}.
 */
export function useBeginEncrypt() {
  return useMutation({
    ...ALWAYS,
    ...SECRET_MUTATION,
    mutationFn: async (password: Secret): Promise<IssuedKey> => {
      const { data, error } = await api.POST('/api/book/encrypt/key', {
        body: { password: password.take() },
      })
      if (error || !data?.recoveryKey || !data.issuanceId) throw apiError(error)
      return { recoveryKey: data.recoveryKey, issuanceId: data.issuanceId }
    },
  })
}

/**
 * Encrypt this book, step 2: the recovery key's last group typed back; the book is encrypted. The
 * group is part of the key, so the mutation is forgotten as soon as nothing shows it.
 */
export function useFinishEncrypt() {
  const client = useQueryClient()
  return useStateChange(async ({ issuanceId, lastGroup }: Confirmation) => {
    const { data, error } = await api.POST('/api/book/encrypt', { body: { issuanceId, lastGroup } })
    return reportRekey(client, data, error, 'encrypted')
  }, KEY_CHANGE)
}

/**
 * Replace the recovery key, step 1: the password typed again; answers the new recovery key, which
 * the caller copies into component state and then resets the mutation, and whether the book has a
 * machine key that step 2 will stop from working (the server's machine key file does not hold it),
 * and whether anyone's sign-in password unlocks the book, which step 2 always stops.
 */
export function useBeginRotate() {
  return useMutation({
    ...ALWAYS,
    ...SECRET_MUTATION,
    mutationFn: async (password: Secret) => {
      const { data, error } = await api.POST('/api/book/rotate/key', {
        body: { password: password.take() },
      })
      if (error || !data?.recoveryKey || !data.issuanceId) throw apiError(error)
      return {
        recoveryKey: data.recoveryKey,
        issuanceId: data.issuanceId,
        machineKeyDropped: data.machineKeyDropped === true,
        signInUnlockDropped: data.signInUnlockDropped === true,
      }
    },
  })
}

/**
 * Replace the recovery key, step 2: the new key's last group typed back; the book is re-encrypted.
 * `machineKeyDropped` is step 1's answer.
 */
export function useFinishRotate() {
  const client = useQueryClient()
  return useStateChange(
    async ({
      issuanceId,
      lastGroup,
      machineKeyDropped,
    }: Confirmation & { machineKeyDropped: boolean }) => {
      const { data, error } = await api.POST('/api/book/rotate', {
        body: { issuanceId, lastGroup },
      })
      return reportRekey(client, data, error, 'rotated', machineKeyDropped)
    },
    KEY_CHANGE,
  )
}

/** Remove the book's encryption: the password typed again, once the warning is confirmed. */
export function useRemoveEncryption() {
  const client = useQueryClient()
  return useStateChange(async (password: Secret) => {
    const { data, error } = await api.POST('/api/book/decrypt', {
      body: { password: password.take(), confirmNotEncrypted: true },
    })
    return reportRekey(client, data, error, 'decrypted')
  }, KEY_CHANGE)
}

/**
 * Change the book password, with the current password or the recovery key. With the recovery key
 * the key file is made afresh, without a machine key's wrap or anyone's sign-in password's; with
 * the password it keeps them.
 */
export function useChangePassword() {
  const client = useQueryClient()
  return useStateChange(
    async (
      input: ({ password: Secret } | { recoveryKey: Secret }) & {
        newPassword: Secret
        /** Heard even when the form that sent the change has been taken off the screen. */
        changed?: () => void
      },
    ) => {
      const current =
        'password' in input
          ? { password: input.password.take() }
          : { recoveryKey: input.recoveryKey.take() }
      const { data, error } = await api.POST('/api/book/password', {
        body: { ...current, newPassword: input.newPassword.take() },
      })
      if (error || !data) throw apiError(error)
      setRekeyDone('passwordChanged')
      forgetOldPasswordKept()
      if (!('password' in input)) {
        machineWrapDropped(client)
        signInWrapsDropped(client)
      }
      input.changed?.()
      return data
    },
    KEY_CHANGE,
  )
}

/** What a re-key did. With `Pending`: it is done, but a start is still to finish the key file. */
export type RekeyKind = 'encrypted' | 'decrypted' | 'rotated'

/** A change to the book's encryption, or a restore, that has just finished, for the screen to report. */
export type RekeyDone =
  | RekeyKind
  | `${RekeyKind}Pending`
  | 'passwordChanged'
  | 'failed'
  | 'restored'
  | 'restoreFailed'
  | 'restorePending'

function reportRekey(
  client: QueryClient,
  data: BookStatus | undefined,
  error: unknown,
  done: RekeyKind,
  machineKeyDropped = false,
): BookStatus {
  const failure = error || !data ? apiError(error) : null
  const pending = failure?.code === 'BOOK_REKEY_KEY_FILE_PENDING'
  if (!failure || pending) {
    setRekeyDone(pending ? `${done}Pending` : done)
    // Set here, not left to the socket's status, which this window may miss.
    if (machineKeyDropped) machineWrapDropped(client)
    if (done === 'rotated') signInWrapsDropped(client)
  }
  if (pending) {
    // The change is made all the same: ask, in case this window heard nothing of it.
    void client.invalidateQueries({ queryKey: BOOK_STATE_KEY })
  }
  if (failure?.code === 'BOOK_REKEY_FAILED') setRekeyDone('failed')
  if (failure?.code === 'BOOK_REKEY_PLAIN_COPY_LEFT') {
    setRekeyDone('failed')
    // The copy is reported from the book's state: ask, in case this window heard nothing of it.
    void client.invalidateQueries({ queryKey: BOOK_STATE_KEY })
  }
  if (failure || !data) throw failure
  return data
}

/** By the book it was done to ({@link bookKey}): another book shown since has nothing to report. */
const rekeysDone = new Map<string, RekeyDone>()
/** Counts the changes after which a recovery key shown earlier no longer opens the book. */
let keyGeneration = 0
const rekeyDoneListeners = new Set<() => void>()

/**
 * Records a finished change, so Settings can report it. Set by the mutation itself, not the form
 * that started it: the window shows the re-keying screen while the book is copied, which unmounts
 * that form. Not a secret; kept until dismissed or the page is reloaded.
 */
export function setRekeyDone(done: RekeyDone | null) {
  if (
    done === 'rotated' ||
    done === 'rotatedPending' ||
    done === 'decrypted' ||
    done === 'decryptedPending' ||
    done === 'restored' ||
    done === 'restorePending'
  )
    keyGeneration++
  if (done) rekeysDone.set(bookKey('rekey'), done)
  else rekeysDone.delete(bookKey('rekey'))
  rekeyDoneListeners.forEach((l) => l())
}

/** The change {@link setRekeyDone} last recorded for the book shown, or null. */
export function useRekeyDone(): RekeyDone | null {
  return useSyncExternalStore(subscribeRekeyDone, () => rekeysDone.get(bookKey('rekey')) ?? null)
}

/**
 * Goes up each time the recovery key or the book is replaced or encryption removed: a key shown under an
 * earlier value no longer opens the book, even if the page missed the re-keying screen and stayed
 * mounted.
 */
export function useKeyGeneration(): number {
  return useSyncExternalStore(subscribeRekeyDone, () => keyGeneration)
}

function subscribeRekeyDone(onChange: () => void) {
  rekeyDoneListeners.add(onChange)
  return () => {
    rekeyDoneListeners.delete(onChange)
  }
}

/** The query key of whether the book has a machine key: book data, dropped when the book closes. */
export const MACHINE_KEY_KEY = ['machine-key']

/**
 * Records that a change this window made has removed the machine wrap: at once, so a key shown
 * earlier is hidden without waiting for a status read, and a read still on its way cannot undo it.
 */
function machineWrapDropped(client: QueryClient) {
  void client.cancelQueries({ queryKey: MACHINE_KEY_KEY })
  client.setQueryData(MACHINE_KEY_KEY, false)
}

/** The query key of whether this person's sign-in password unlocks the book; book data too. */
export const SIGN_IN_UNLOCK_KEY = ['sign-in-unlock']

/** As {@link machineWrapDropped}, for the wraps made from sign-in passwords. */
function signInWrapsDropped(client: QueryClient) {
  void client.cancelQueries({ queryKey: SIGN_IN_UNLOCK_KEY })
  client.setQueryData(SIGN_IN_UNLOCK_KEY, false)
}

let keyChangesStaged = 0
const stagedListeners = new Set<() => void>()

function setStaged(change: number) {
  keyChangesStaged += change
  stagedListeners.forEach((l) => l())
}

/**
 * Marks a new recovery key as shown and waiting to be confirmed while `staged` is true and
 * the caller is mounted. Making or revoking a machine key meanwhile would drop it on the server, as
 * would letting a sign-in password unlock the book.
 */
export function useStageKeyChange(staged: boolean) {
  useEffect(() => {
    if (!staged) return
    setStaged(1)
    return () => setStaged(-1)
  }, [staged])
}

/** Whether a new recovery key in this window is waiting to be confirmed ({@link useStageKeyChange}). */
export function useKeyChangeStaged(): boolean {
  return useSyncExternalStore(
    (onChange) => {
      stagedListeners.add(onChange)
      return () => {
        stagedListeners.delete(onChange)
      }
    },
    () => keyChangesStaged > 0,
  )
}

/** The mutation key of making or revoking the machine key or a sign-in password's wrap. */
export const MACHINE_KEY_MUTATION = ['machine-key-change']

/**
 * Whether a machine key is being made or revoked in this window. Re-keying, removing encryption and
 * changing the password wait for it, and it waits for them ({@link useBookChangeBusy}): a re-key
 * can drop the machine wrap, so the two must not overlap, or a key could be shown for a book it no
 * longer opens.
 */
export function useMachineKeyBusy(): boolean {
  return useIsMutating({ mutationKey: MACHINE_KEY_MUTATION }) > 0
}

/**
 * Whether a re-key, the removal of encryption, a password change or a restore is running in this window: the
 * changes that can drop the machine wrap. Other saves do not count.
 */
export function useBookChangeBusy(): boolean {
  return useIsMutating({ mutationKey: KEY_CHANGE_MUTATION }) > 0
}

/** The name the machine key's text download always has. */
export const MACHINE_KEY_FILE = 'money-redux-machine-key.txt'

/** Whether the unlocked, encrypted book has a machine key (D18.5). */
export function useMachineKey() {
  return useQuery({
    ...ALWAYS,
    queryKey: MACHINE_KEY_KEY,
    queryFn: async () => {
      const { data, error } = await api.GET('/api/book/machine-key')
      if (error || !data) throw apiError(error)
      return data.present
    },
  })
}

/**
 * Make a machine key: the password typed again; answers the new key, which the caller copies into
 * component state and then resets the mutation, as for {@link useBeginSetup}. It replaces any
 * machine key the book had.
 */
export function useMakeMachineKey() {
  const client = useQueryClient()
  return useMutation({
    ...ALWAYS,
    mutationKey: MACHINE_KEY_MUTATION,
    ...SECRET_MUTATION,
    mutationFn: async (password: Secret) => {
      const { data, error } = await api.POST('/api/book/machine-key', {
        body: { password: password.take() },
      })
      if (error || !data?.machineKey) throw apiError(error)
      return data.machineKey
    },
    // A status read still on its way must not overwrite what this change sets.
    onMutate: () => client.cancelQueries({ queryKey: MACHINE_KEY_KEY }),
    onSuccess: () => client.setQueryData(MACHINE_KEY_KEY, true),
  })
}

/** Revoke the machine key: the password typed again; the server then starts locked. */
export function useRevokeMachineKey() {
  const client = useQueryClient()
  return useMutation({
    ...ALWAYS,
    mutationKey: MACHINE_KEY_MUTATION,
    ...SECRET_MUTATION,
    mutationFn: async (password: Secret) => {
      const { data, error } = await api.POST('/api/book/machine-key/revoke', {
        body: { password: password.take() },
      })
      if (error || !data) throw apiError(error)
      return data.present
    },
    onMutate: () => client.cancelQueries({ queryKey: MACHINE_KEY_KEY }),
    onSuccess: (present) => client.setQueryData(MACHINE_KEY_KEY, present),
  })
}

/** Saves the machine key as a text file, made in the browser, under {@link MACHINE_KEY_FILE}. */
export function downloadMachineKey(text: string) {
  saveText(text, MACHINE_KEY_FILE)
}

/** Session storage, for each book: which opening of it left the old password in place. Not a secret. */
const OLD_PASSWORD_KEPT = 'moneyredux.oldPasswordKept'

/** The book was opened with its recovery key, and no new password has been set since. */
export type OldPassword = {
  /** The state number of that opening: once the book is closed, the note no longer applies. */
  stateNumber: number
  /** The password changes counted then: once it moves, a new password has been set somewhere. */
  passwordChanges: number
  /** The key file was found missing or invalid, so no password opens the book. */
  keyFileUnusable: boolean
}

// Held here as well, for a browser that refuses session storage.
const oldPasswords = new Map<string, string>()
const oldPasswordListeners = new Set<() => void>()

function readOldPassword(): string | null {
  const key = bookKey(OLD_PASSWORD_KEPT)
  try {
    return sessionStorage.getItem(key)
  } catch {
    return oldPasswords.get(key) ?? null
  }
}

function writeOldPassword(value: string | null) {
  const key = bookKey(OLD_PASSWORD_KEPT)
  if (value === null) oldPasswords.delete(key)
  else oldPasswords.set(key, value)
  try {
    if (value === null) sessionStorage.removeItem(key)
    else sessionStorage.setItem(key, value)
  } catch {
    // Storage refused: kept for this page only.
  }
  oldPasswordListeners.forEach((l) => l())
}

/** Notes that the password was not changed after a recovery, for {@link useOldPasswordKept}. */
export function noteOldPasswordKept(note: OldPassword) {
  writeOldPassword(JSON.stringify(note))
}

function forgetOldPasswordKept() {
  writeOldPassword(null)
}

/** What {@link noteOldPasswordKept} last noted, or null. It outlasts a reload of the page. */
export function useOldPasswordKept(): OldPassword | null {
  const value = useSyncExternalStore((onChange) => {
    oldPasswordListeners.add(onChange)
    return () => {
      oldPasswordListeners.delete(onChange)
    }
  }, readOldPassword)
  return value === null ? null : parseOldPassword(value)
}

/** A saved note that cannot be read is no note: it must not stop the app from showing. */
function parseOldPassword(value: string): OldPassword | null {
  try {
    return JSON.parse(value) as OldPassword | null
  } catch {
    return null
  }
}
