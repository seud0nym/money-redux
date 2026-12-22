import type { TFunction } from 'i18next'
import { ApiError, errorText } from '../api/errors'

/** The text for a refused change to a payee or category; a stale one is worded for these screens. */
export function listError(t: TFunction, err: unknown): string {
  return err instanceof ApiError && err.code === 'STALE' ? t('lists.stale') : errorText(t, err)
}
