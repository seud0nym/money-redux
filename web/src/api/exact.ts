/** Whether a whole number anywhere in an answer is past 2^53 - 1, so that `JSON.parse` may have changed it. */
export function holdsInexact(value: unknown): boolean {
  if (typeof value === 'number') return Number.isInteger(value) && !Number.isSafeInteger(value)
  return typeof value === 'object' && value !== null && Object.values(value).some(holdsInexact)
}
