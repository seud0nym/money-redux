const KEY = 'money-redux.forecast.accounts'

/** What reading the remembered choice found. */
export interface ForecastChoiceRead {
  /** The accounts last picked, or null for the default (every open account in forecasts). */
  choice: string[] | null
  /** True when something was stored but could not be read, so the default is used instead. */
  failed: boolean
}

/**
 * The accounts the user last picked for the forecast chart. Kept in this browser's storage. A
 * value that is missing is the default; one that is unreadable, or not a list of strings, is also
 * the default but reported as failed, so the page can say the choice was lost.
 */
export function readForecastChoice(storage?: Pick<Storage, 'getItem'>): ForecastChoiceRead {
  try {
    const raw = (storage ?? localStorage).getItem(KEY)
    if (raw === null) return { choice: null, failed: false }
    const parsed: unknown = JSON.parse(raw)
    if (Array.isArray(parsed) && parsed.every((u) => typeof u === 'string')) {
      return { choice: parsed, failed: false }
    }
  } catch {
    // Reported below: the stored choice could not be read.
  }
  return { choice: null, failed: true }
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
