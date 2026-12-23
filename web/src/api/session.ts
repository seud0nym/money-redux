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
