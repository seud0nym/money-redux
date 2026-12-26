import { useSyncExternalStore } from 'react'

/** Names the book a request is for (the server's `Books.HEADER`). */
export const BOOK_HEADER = 'X-MoneyRedux-Book'

/** In place of a book's id in the socket's address: this window shows the list of books. */
const NO_BOOK = 'none'

/** Session storage: the book this window shows, so that a reload shows it again. */
const KEPT = 'moneyredux.book'

/**
 * The book this window shows, by its id in the server's list: undefined until the server has told
 * it, null while the window shows the list instead. All tabs share the cookie, and each may show
 * another book, so every request and the socket say which one they are for.
 */
let shown: string | null | undefined = kept()

/** How often the window has turned to another book, or to the list; and whether the user chose the last. */
export type Turn = { count: number; chosen: boolean }
let turn: Turn = { count: 0, chosen: false }
const listeners = new Set<() => void>()

function kept(): string | undefined {
  try {
    return sessionStorage.getItem(KEPT) ?? undefined
  } catch {
    return undefined
  }
}

function show(id: string | null | undefined) {
  shown = id
  try {
    if (id) sessionStorage.setItem(KEPT, id)
    else sessionStorage.removeItem(KEPT)
  } catch {
    // Storage refused: a reload asks the server which book to show.
  }
}

export function shownBook(): string | null | undefined {
  return shown
}

/** The header that ties a request to the book this window shows; none until it is known. */
export function bookHeaders(): Record<string, string> {
  return shown ? { [BOOK_HEADER]: shown } : {}
}

/** The query of the socket's address that does. */
export function bookQuery(): string {
  if (shown === undefined) return ''
  return `?book=${encodeURIComponent(shown ?? NO_BOOK)}`
}

/** The server has answered for a book while this window did not know which it shows. */
export function noteShownBook(id: string | undefined) {
  if (shown === undefined && id) show(id)
}

/**
 * Turns the window to a book, with null to the list, or with undefined to whichever the server says.
 * What it held of the last one goes: the book
 * gate starts afresh ({@link useBookTurn}).
 *
 * @param chosen whether the user picked it, rather than the app finding it at the start
 */
export function turnToBook(id: string | null | undefined, chosen = false) {
  show(id)
  turn = { count: turn.count + 1, chosen }
  listeners.forEach((l) => l())
}

/** How often {@link forgetShownBook} has been called. */
let forgotten = 0

/** The session has ended: whoever signs in next in this window starts with their own book. */
export function forgetShownBook() {
  forgotten++
  show(undefined)
}

/**
 * For a request that starts now, and whose answer may say which book to show: whether the session
 * has ended since, so that the answer is not for whoever signs in next.
 */
export function bookForgottenLater(): () => boolean {
  const now = forgotten
  return () => forgotten !== now
}

/** For a request that starts now: whether the window has turned to another book since. */
export function bookTurnedLater(): () => boolean {
  const now = turn
  return () => turn !== now
}

export function useBookTurn(): Turn {
  return useSyncExternalStore(
    (l) => {
      listeners.add(l)
      return () => listeners.delete(l)
    },
    () => turn,
  )
}

/** The name under which the browser stores something of the book shown, apart from any other's. */
export function bookKey(name: string): string {
  return shown ? `${name}.${shown}` : name
}
