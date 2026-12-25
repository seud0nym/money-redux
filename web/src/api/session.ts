import { useSyncExternalStore } from 'react'

/**
 * Whether the server has refused this window's cookie (401). In standalone mode its token is missing
 * or from an earlier launch, and nothing recovers it but opening the app again; in server mode the
 * session is over, and signing in recovers it. The app stops retrying, and the sign-in gate takes its
 * place ({@link useUnauthorized}).
 */
let unauthorized = false
/** Counts the sign-ins of this window. */
let signIns = 0
const listeners = new Set<() => void>()

/** Names the sign-in a request is of (the server's `SignIn.SESSION_HEADER`), both ways. */
export const SESSION_HEADER = 'X-MoneyRedux-Session'

/**
 * The sign-in this window's screens are of, in server mode: the first one the server names after the
 * window signs in or opens. The cookie is not enough to tell, as all tabs share it and another may
 * have signed in as someone else since.
 */
let shown: string | undefined

/** The header that ties a request to what this window shows; none until the server has named it. */
export function sessionHeaders(): Record<string, string> {
  return shown === undefined ? {} : { [SESSION_HEADER]: shown }
}

/**
 * For a request that starts now: takes the sign-in its answer names. One that is not the window's
 * means that another tab has signed in, so what this window shows is over.
 */
export function noteSessionLater(): (answered: string | null) => void {
  const now = signIns
  return (answered) => {
    if (answered === null || signIns !== now) return
    if (shown === undefined) shown = answered
    else if (shown !== answered) markUnauthorized()
  }
}

/** For a request that starts now: whether the window has signed in again since. */
export function signedInAgainLater(): () => boolean {
  const now = signIns
  return () => signIns !== now
}

export function markUnauthorized() {
  if (unauthorized) return
  unauthorized = true
  listeners.forEach((l) => l())
}

/**
 * {@link markUnauthorized} for something that starts now (a request, a socket): it does nothing once
 * the window has signed in again, so a late refusal of the last session does not end the new one.
 */
export function markUnauthorizedLater(): () => void {
  const now = signIns
  return () => {
    if (signIns === now) markUnauthorized()
  }
}

export function isUnauthorized() {
  return unauthorized
}

/** This window has signed in, so the server accepts its requests again. */
export function resetUnauthorized() {
  unauthorized = false
  shown = undefined
  signIns++
  listeners.forEach((l) => l())
}

export function useUnauthorized() {
  return useSyncExternalStore(
    (l) => {
      listeners.add(l)
      return () => listeners.delete(l)
    },
    () => unauthorized,
  )
}

/**
 * A book route answered 423: the book was locked (from another window, or the server restarted
 * locked). The book gate listens and asks the server for the book's state again.
 */
const lockedListeners = new Set<() => void>()

export function markBookLocked() {
  lockedListeners.forEach((l) => l())
}

export function onBookLocked(listener: () => void): () => void {
  lockedListeners.add(listener)
  return () => {
    lockedListeners.delete(listener)
  }
}
