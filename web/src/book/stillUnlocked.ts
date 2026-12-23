/** The parameter the server's launch redirect sets (`Guard.STILL_UNLOCKED_TARGET`). */
const PARAMETER = 'stillUnlocked'

/**
 * Whether this window was launched onto a book that was still unlocked, and takes the mark off the
 * address, so that a reload does not say it again. Call once, before the app renders.
 */
export function takeStillUnlocked(): boolean {
  const url = new URL(window.location.href)
  if (!url.searchParams.has(PARAMETER)) return false
  url.searchParams.delete(PARAMETER)
  window.history.replaceState(window.history.state, '', url)
  return true
}
