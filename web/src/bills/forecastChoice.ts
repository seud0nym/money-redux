const KEY = 'money-redux.forecast.accounts'

/**
 * The accounts the user last picked for the forecast chart, or null when they have not picked
 * any (the default: every open account included in forecasts). Kept in this browser's storage; a
 * value that is not a list of strings is ignored.
 */
export function readForecastChoice(
  storage: Pick<Storage, 'getItem'> = localStorage,
): string[] | null {
  try {
    const parsed: unknown = JSON.parse(storage.getItem(KEY) ?? 'null')
    if (Array.isArray(parsed) && parsed.every((u) => typeof u === 'string')) return parsed
  } catch {
    // Unreadable or unavailable storage is the same as no choice.
  }
  return null
}

/**
 * Remembers the picked accounts. Returns false when the browser would not keep them (storage full
 * or blocked), so the page can say so; the choice still applies for this visit.
 */
export function saveForecastChoice(uids: string[], storage?: Pick<Storage, 'setItem'>): boolean {
  try {
    ;(storage ?? localStorage).setItem(KEY, JSON.stringify(uids))
    return true
  } catch {
    return false
  }
}
