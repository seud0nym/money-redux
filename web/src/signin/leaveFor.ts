/** Leaves the app for another site's page. On its own so that a test can stand in for it. */
export function leaveFor(url: string) {
  window.location.assign(url)
}
