/** Which way a transaction's money goes: out of the account, into it, or to or from another. */
export type EntryType = 'out' | 'in' | 'transfer'

export const ENTRY_TYPES: readonly EntryType[] = ['out', 'in', 'transfer']

/** The names (keys under `register.type`) of money out and money in, by kind of account. */
const NAMES: Record<string, readonly [string, string]> = {
  credit_card: ['charge', 'credit'],
  asset: ['decrease', 'increase'],
  // Of what is owed: money out of a liability is owing more.
  liability: ['increase', 'decrease'],
}

/** The names of the types of an account's transactions; none for a loan, which has no types. */
export function typeNames(kind: string): Record<EntryType, string> | undefined {
  if (kind === 'loan') return undefined
  const [out, into] = NAMES[kind] ?? ['payment', 'deposit']
  return { out, in: into, transfer: 'transfer' }
}

/** Which way an amount moves money. One of nothing goes out, as a new transaction does. */
export function directionOf(amountCents: number): 'out' | 'in' {
  return amountCents > 0 ? 'in' : 'out'
}

/** A balance as an account's page shows it: with its sign, but what is owed on a loan has none. */
export function shownBalance(kind: string, cents: number): number {
  return kind === 'loan' && cents !== 0 ? -cents : cents
}

/**
 * The type a letter picks: the next after `current`, going round, whose name starts with it. So
 * with two names of one letter, the letter goes from one to the other.
 */
export function typeByLetter(
  letter: string,
  current: EntryType,
  names: Record<EntryType, string>,
  language?: string,
): EntryType | undefined {
  const at = ENTRY_TYPES.indexOf(current)
  return [...ENTRY_TYPES.slice(at + 1), ...ENTRY_TYPES.slice(0, at + 1)].find(
    (type) =>
      letter.localeCompare([...names[type]][0] ?? '', language, { sensitivity: 'base' }) === 0,
  )
}
