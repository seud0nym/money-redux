import type { TFunction } from 'i18next'
import { ApiError, errorText } from '../api/errors'

/** As {@link errorText}, but a stale write is of the statement, not of one transaction. */
export function statementError(t: TFunction, err: unknown): string {
  if (err instanceof ApiError && err.code === 'STALE') return t('reconcile.stale')
  return errorText(t, err)
}
