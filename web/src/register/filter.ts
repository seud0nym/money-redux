import type { RegisterRow } from './useRegister'

/**
 * Whether a row matches the filter: `needle`, lower-cased for `locale`, is a substring of its
 * payee, memo, number, transfer account or a category name on its path.
 */
export function matchesText(row: RegisterRow, needle: string, locale?: string): boolean {
  if (!needle) return true
  const fields = [
    row.payeeName,
    row.memo,
    row.number,
    row.transfer?.accountName,
    ...(row.categoryPath ?? []),
  ]
  return fields.some((f) => f != null && f.toLocaleLowerCase(locale).includes(needle))
}
