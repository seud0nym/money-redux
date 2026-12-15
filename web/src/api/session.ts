import { useSyncExternalStore } from 'react'

/**
 * Whether the server has refused this window's token (401): in standalone mode the cookie is missing
 * or from an earlier launch. Nothing recovers it but opening the app again, so the app stops retrying
 * and shows a message ({@link useUnauthorized}).
 */
let unauthorized = false
const listeners = new Set<() => void>()

export function markUnauthorized() {
  if (unauthorized) return
  unauthorized = true
  listeners.forEach((l) => l())
}

export function isUnauthorized() {
  return unauthorized
}

/** Test hook: forget a 401. */
export function resetUnauthorized() {
  unauthorized = false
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
